/*
 * static-run.c (libccstaticrun.so) —— HachiNeo 洁净室 AArch64 -nostdlib 静态 ET_EXEC 加载器
 *
 * 设计目标：
 *   - 100% 零外部依赖（-nostdlib -static-pie）、零 PT_INTERP、零 DT_NEEDED、零动态重定位、全段 16KB 对齐；
 *   - 在 Android targetSdk 36 (W^X) 下作为 APK 原生库目录中的可执行加载器，用户态映射并启动
 *     无 PT_INTERP 的静态 AArch64 ET_EXEC（如 16KB 对齐的静态 musl codex 二进制）；
 *   - 严格预检 ELF64 / AArch64 / ET_EXEC / W^X / 整数溢出 / 16KB 页同余与非重叠，绝不降级匿名拷贝；
 *   - 不提前锁定 PT_GNU_RELRO（对齐内核 fs/binfmt_elf.c，交由目标 libc 自行只读化）；
 *   - 跳转前显式 close(tgt_fd) 与 close(self_fd) 杜绝 FD 泄露；
 *   - 内置 PR_SET_DUMPABLE=0（CCAPP_NODUMP 默认 fail-closed，仅精确等于 "0" 时关闭）与
 *     PR_SET_PDEATHSIG=SIGKILL + CCAPP_EXPECTED_PPID 严格正整数防孤儿校验；
 *   - 支持显式模式与 arg0 软链自调用（STATIC_RUN_TARGET_ELF + (st_dev, st_ino) 防自指递归）；
 *   - 兼容经 Bionic /system/bin/linker64 沙盒拉起时原始栈首项残留的 linker64 路径。
 *
 * 启动协议：
 *   Mode A（显式）：
 *     libccstaticrun.so --ccapp-static-exec <abs_target_elf> -- <argv0> [args...]
 *   Mode B（隐式 arg0 软链，如 apply_patch -> libccstaticrun.so）：
 *     从 envp 读取 STATIC_RUN_TARGET_ELF=<abs_target_elf>，原样透传 argv[0..argc-1]。
 *
 * 宿主机单测 / libFuzzer 复用：
 *   定义 STATIC_RUN_HOST_TEST 后直接 #include 本文件，即可零修改复用全部纯 C 校验与解析逻辑
 *   （ELF64 规划器、auxv 重建器、安全环境变量解析器、路径规范化与启动参数解析器），
 *   生产 -nostdlib 编译路径不受任何影响。
 */
#include <stdint.h>
#include <stddef.h>

/* ---- Error codes for pure ELF / auxv / env / launch validators ---- */
#define SR_OK                   0
#define SR_ERR_BAD_PAGESZ      (-1)
#define SR_ERR_SHORT_EHDR      (-2)
#define SR_ERR_BAD_MAGIC       (-3)
#define SR_ERR_BAD_CLASS_DATA  (-4)
#define SR_ERR_BAD_TYPE_MACH   (-5)
#define SR_ERR_BAD_PHENTSIZE   (-6)
#define SR_ERR_BAD_PHNUM       (-7)
#define SR_ERR_PHDRS_OOB       (-8)
#define SR_ERR_PT_INTERP       (-9)
#define SR_ERR_TOO_MANY_LOADS  (-10)
#define SR_ERR_WX_SEGMENT      (-11)
#define SR_ERR_FILESZ_GT_MEMSZ (-12)
#define SR_ERR_VADDR_OVERFLOW  (-13)
#define SR_ERR_OFF_OVERFLOW    (-14)
#define SR_ERR_SEG_PAST_EOF    (-15)
#define SR_ERR_PAGE_CONGRUENCE (-16)
#define SR_ERR_ALIGN_OVERFLOW  (-17)
#define SR_ERR_BAD_VA_RANGE    (-18)
#define SR_ERR_PAGE_OVERLAP    (-19)
#define SR_ERR_NO_LOAD         (-20)
#define SR_ERR_NO_AT_PHDR      (-21)
#define SR_ERR_BAD_ENTRY       (-22)
#define SR_ERR_BAD_ALIGN       (-23)
#define SR_ERR_EXEC_STACK      (-24)

/* ---- ELF64 constants (prefixed SR_ to avoid host <elf.h> collisions) ---- */
#define SR_EI_NIDENT    16
#define SR_EI_CLASS     4
#define SR_EI_DATA      5
#define SR_ELFCLASS64   2
#define SR_ELFDATA2LSB  1
#define SR_ET_EXEC      2
#define SR_EM_AARCH64   183

#define SR_PT_LOAD      1
#define SR_PT_INTERP    3
#define SR_PT_PHDR      6
#define SR_PT_GNU_STACK 0x6474e551u
#define SR_PT_GNU_RELRO 0x6474e552u

#define SR_PF_X         1u
#define SR_PF_W         2u
#define SR_PF_R         4u

/* ---- auxv types ---- */
#define SR_AT_NULL          0
#define SR_AT_PHDR          3
#define SR_AT_PHENT         4
#define SR_AT_PHNUM         5
#define SR_AT_PAGESZ        6
#define SR_AT_BASE          7
#define SR_AT_FLAGS         8
#define SR_AT_ENTRY         9
#define SR_AT_UID           11
#define SR_AT_EUID          12
#define SR_AT_GID           13
#define SR_AT_EGID          14
#define SR_AT_PLATFORM      15
#define SR_AT_HWCAP         16
#define SR_AT_CLKTCK        17
#define SR_AT_DCACHEBSIZE   19
#define SR_AT_ICACHEBSIZE   20
#define SR_AT_UCACHEBSIZE   21
#define SR_AT_SECURE        23
#define SR_AT_BASE_PLATFORM 24
#define SR_AT_RANDOM        25
#define SR_AT_HWCAP2        26
#define SR_AT_HWCAP3        29
#define SR_AT_EXECFN        31
#define SR_AT_SYSINFO_EHDR  33
#define SR_AT_MINSIGSTKSZ   51

#define SR_MAX_PHDRS        128
#define SR_MAX_LOADS        64
#define SR_MAX_AUXV         64
#define SR_PATH_MAX         4096
#define SR_MIN_ENFORCE_PGSZ 16384ULL
#define SR_USER_VA_LIMIT    0x0001000000000000ULL /* 48-bit canonical AArch64 user VA ceiling */
#define SR_INT32_MAX_U64    2147483647ULL

#ifdef STATIC_RUN_HOST_TEST
#define SR_HELPER static __attribute__((unused))
#else
#define SR_HELPER static
#endif

typedef struct {
    uint8_t  e_ident[SR_EI_NIDENT];
    uint16_t e_type;
    uint16_t e_machine;
    uint32_t e_version;
    uint64_t e_entry;
    uint64_t e_phoff;
    uint64_t e_shoff;
    uint32_t e_flags;
    uint16_t e_ehsize;
    uint16_t e_phentsize;
    uint16_t e_phnum;
    uint16_t e_shentsize;
    uint16_t e_shnum;
    uint16_t e_shstrndx;
} StaticRunEhdr;

typedef struct {
    uint32_t p_type;
    uint32_t p_flags;
    uint64_t p_offset;
    uint64_t p_vaddr;
    uint64_t p_paddr;
    uint64_t p_filesz;
    uint64_t p_memsz;
    uint64_t p_align;
} StaticRunPhdr;

typedef struct {
    uint64_t a_type;
    uint64_t a_val;
} StaticRunAuxv;

typedef struct {
    uint64_t map_lo;
    uint64_t map_hi;
    uint64_t p_vaddr;
    uint64_t p_offset;
    uint64_t p_filesz;
    uint64_t p_memsz;
    uint32_t p_flags;
} StaticRunLoadSeg;

typedef struct {
    StaticRunLoadSeg loads[SR_MAX_LOADS];
    size_t   nloads;
    uint64_t entry;
    uint64_t at_phdr;
    uint16_t phent;
    uint16_t phnum;
} StaticRunElfPlan;

typedef struct {
    uint64_t dev;
    uint64_t ino;
} StaticRunFileId;

typedef struct {
    int explicit_mode;
    const char *loader_argv0;
    const char *target_elf;
    char *const *target_argv;
    uint64_t target_argc;
} StaticRunLaunch;

typedef struct {
    uint64_t pgsz;
    uint64_t old_vdso;
    uint64_t at_phdr;
    uint16_t phent;
    uint16_t phnum;
    uint64_t entry;
    uint64_t new_random_addr;
    uint64_t new_execfn_addr;
    uint64_t new_platform_addr;
    uint64_t new_base_platform_addr;
    const StaticRunLoadSeg *loads;
    size_t nloads;
} StaticRunAuxvIn;

_Static_assert(sizeof(StaticRunEhdr) == 64, "StaticRunEhdr must be 64 bytes");
_Static_assert(sizeof(StaticRunPhdr) == 56, "StaticRunPhdr must be 56 bytes");
_Static_assert(sizeof(StaticRunAuxv) == 16, "StaticRunAuxv must be 16 bytes");

/* ---- Pure freestanding memory & string primitives (shared with host tests) ---- */
SR_HELPER void sr_memcpy(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    for (size_t i = 0; i < n; i++) d[i] = s[i];
}

SR_HELPER void sr_memset(void *dst, int c, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    uint8_t v = (uint8_t)c;
    for (size_t i = 0; i < n; i++) d[i] = v;
}

SR_HELPER size_t sr_slen(const char *s) {
    size_t n = 0;
    if (!s) return 0;
    while (s[n]) n++;
    return n;
}

SR_HELPER int sr_streq(const char *a, const char *b) {
    if (!a || !b) return a == b;
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

SR_HELPER int sr_starts_with(const char *s, const char *p) {
    if (!s || !p) return 0;
    while (*p) {
        if (*s++ != *p++) return 0;
    }
    return 1;
}

SR_HELPER const char *sr_find_env(char *const *envp, const char *prefix) {
    if (!envp || !prefix) return 0;
    size_t plen = sr_slen(prefix);
    for (size_t i = 0; envp[i]; i++) {
        if (sr_starts_with(envp[i], prefix)) return envp[i] + plen;
    }
    return 0;
}

/* ---- Pure security env parsers ---- */

/*
 * CCAPP_NODUMP 解析（严格 fail-closed）：
 *   - 未设置 / 空串 / "1" => *out = 1, return 0
 *   - 精确等于 "0"        => *out = 0, return 0（唯一允许关闭 PR_SET_DUMPABLE(0) 的值）
 *   - 其余任何非法值（"0 "、"false"、"off"、"2" 等）=> *out = 1, return -1
 */
SR_HELPER int static_run_parse_nodump(const char *s, int *out) {
    if (!out) return -1;
    if (!s || s[0] == '\0') {
        *out = 1;
        return 0;
    }
    if (sr_streq(s, "1")) {
        *out = 1;
        return 0;
    }
    if (sr_streq(s, "0")) {
        *out = 0;
        return 0;
    }
    *out = 1;
    return -1;
}

/*
 * CCAPP_EXPECTED_PPID 严格纯十进制正整数解析：
 *   - 禁止 NULL / 空串 / 前导 '0' / 负号 / 加号 / 空白 -> -1
 *   - 禁止任意非数字尾随字符（如 "123abc"、"123 "）    -> -2
 *   - 禁止溢出 INT32_MAX (2147483647)                  -> -3
 */
SR_HELPER int static_run_parse_expected_ppid(const char *s, int32_t *out) {
    if (!s || !out || s[0] < '1' || s[0] > '9') return -1;
    uint64_t val = 0;
    for (size_t i = 0; s[i] != '\0'; i++) {
        if (s[i] < '0' || s[i] > '9') return -2;
        val = val * 10ULL + (uint64_t)(s[i] - '0');
        if (val > SR_INT32_MAX_U64) return -3;
    }
    *out = (int32_t)val;
    return 0;
}

/* ---- Pure path normalization, anti-recursion, and argv launch resolver ---- */

SR_HELPER int static_run_same_file_id(StaticRunFileId a, StaticRunFileId b) {
    return a.dev == b.dev && a.ino == b.ino;
}

SR_HELPER int static_run_has_dotdot(const char *p) {
    if (!p) return 1;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *seg = p;
        while (*p && *p != '/') p++;
        if ((size_t)(p - seg) == 2 && seg[0] == '.' && seg[1] == '.') return 1;
    }
    return 0;
}

/* 纯绝对路径规范化：要求以 '/' 开头，折叠重复 '/'、'.' 与 '..'，严禁静默截断 */
SR_HELPER int static_run_normalize_abs_path(const char *in, char *out, size_t out_cap) {
    if (!in || !out || in[0] != '/' || out_cap < 2) return -1;
    size_t out_len = 0;
    const char *p = in;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *seg = p;
        while (*p && *p != '/') p++;
        size_t slen = (size_t)(p - seg);
        if (slen == 1 && seg[0] == '.') continue;
        if (slen == 2 && seg[0] == '.' && seg[1] == '.') {
            while (out_len > 0 && out[out_len - 1] != '/') out_len--;
            if (out_len > 0) out_len--;
            continue;
        }
        if (out_len + 1 + slen + 1 > out_cap) return -2;
        out[out_len++] = '/';
        sr_memcpy(out + out_len, seg, slen);
        out_len += slen;
    }
    if (out_len == 0) out[out_len++] = '/';
    out[out_len] = '\0';
    return 0;
}

/*
 * 解析原始栈上的 argc / argv / envp：
 *   - 跳过 Android 14-17 Bionic linker64 留在原始栈首项的路径；
 *   - Mode A: --ccapp-static-exec <abs_elf> -- <argv0> [args...]
 *   - Mode B: 从 STATIC_RUN_TARGET_ELF 读取绝对路径，原样透传 argv[0..argc-1]
 * 返回 0 成功，或正退出码（100/101/102/103）失败。
 */
SR_HELPER int static_run_resolve_launch(uint64_t argc, char *const *argv,
                                        char *const *envp, StaticRunLaunch *out) {
    if (!out) return 100;
    sr_memset(out, 0, sizeof(*out));
    if (argc == 0 || !argv || !argv[0]) return 100;

    if (argc >= 2 && (sr_streq(argv[0], "/system/bin/linker64") ||
                      sr_streq(argv[0], "/apex/com.android.runtime/bin/linker64"))) {
        argc--;
        argv++;
        if (!argv[0]) return 100;
    }

    out->loader_argv0 = argv[0];

    if (argc >= 2 && argv[1] && sr_streq(argv[1], "--ccapp-static-exec")) {
        if (argc < 5 || !argv[2] || !argv[3] || !sr_streq(argv[3], "--") || !argv[4]) {
            return 101;
        }
        if (argv[2][0] != '/' || static_run_has_dotdot(argv[2])) {
            return 103;
        }
        out->explicit_mode = 1;
        out->target_elf = argv[2];
        out->target_argv = &argv[4];
        out->target_argc = argc - 4;
        return 0;
    }

    const char *env_tgt = sr_find_env(envp, "STATIC_RUN_TARGET_ELF=");
    if (!env_tgt || env_tgt[0] != '/' || static_run_has_dotdot(env_tgt)) {
        return 102;
    }
    out->explicit_mode = 0;
    out->target_elf = env_tgt;
    out->target_argv = argv;
    out->target_argc = argc;
    return 0;
}

/* ---- Pure ELF64 header & program header validator ---- */

SR_HELPER int static_run_validate_ehdr(const StaticRunEhdr *eh, uint64_t file_size) {
    if (!eh) return SR_ERR_SHORT_EHDR;
    if (file_size < sizeof(StaticRunEhdr)) return SR_ERR_SHORT_EHDR;
    if (eh->e_ident[0] != 0x7f || eh->e_ident[1] != 'E' ||
        eh->e_ident[2] != 'L' || eh->e_ident[3] != 'F') {
        return SR_ERR_BAD_MAGIC;
    }
    if (eh->e_ident[SR_EI_CLASS] != SR_ELFCLASS64 ||
        eh->e_ident[SR_EI_DATA] != SR_ELFDATA2LSB) {
        return SR_ERR_BAD_CLASS_DATA;
    }
    if (eh->e_type != SR_ET_EXEC || eh->e_machine != SR_EM_AARCH64) {
        return SR_ERR_BAD_TYPE_MACH;
    }
    if (eh->e_phentsize != sizeof(StaticRunPhdr)) {
        return SR_ERR_BAD_PHENTSIZE;
    }
    if (eh->e_phnum == 0 || eh->e_phnum > SR_MAX_PHDRS) {
        return SR_ERR_BAD_PHNUM;
    }
    uint64_t ph_bytes = (uint64_t)eh->e_phnum * sizeof(StaticRunPhdr);
    if (eh->e_phoff > file_size || ph_bytes > file_size - eh->e_phoff) {
        return SR_ERR_PHDRS_OOB;
    }
    return SR_OK;
}

/*
 * 校验已读取的 ELF64 Header + Program Header 表，产出零重叠、页同余、W^X 安全的映射计划。
 * 注意：刻意忽略 PT_GNU_RELRO，不在跳转前锁死只读，留给目标 musl libc 初始化后自行处理。
 */
SR_HELPER int static_run_plan_phdrs(const StaticRunEhdr *eh, const StaticRunPhdr *phdrs,
                                    uint64_t file_size, uint64_t pgsz,
                                    int require_mapped_phdr, StaticRunElfPlan *out) {
    if (!eh || !phdrs || !out) return SR_ERR_SHORT_EHDR;
    if (pgsz < 4096ULL || (pgsz & (pgsz - 1ULL)) != 0) return SR_ERR_BAD_PAGESZ;

    int rc = static_run_validate_ehdr(eh, file_size);
    if (rc != SR_OK) return rc;

    sr_memset(out, 0, sizeof(*out));
    uint64_t mask = pgsz - 1ULL;
    uint64_t ph_bytes = (uint64_t)eh->e_phnum * sizeof(StaticRunPhdr);
    int has_pt_phdr = 0;
    uint64_t pt_phdr_vaddr = 0;
    uint64_t pt_phdr_memsz = 0;

    for (uint16_t i = 0; i < eh->e_phnum; i++) {
        const StaticRunPhdr *p = &phdrs[i];
        if (p->p_type == SR_PT_INTERP) return SR_ERR_PT_INTERP;
        if (p->p_type == SR_PT_GNU_STACK) {
            if (p->p_flags & SR_PF_X) return SR_ERR_EXEC_STACK;
            continue;
        }
        if (p->p_type == SR_PT_GNU_RELRO) {
            /* Never pre-lock PT_GNU_RELRO before target entry; musl handles it after .init_array */
            continue;
        }
        if (p->p_type == SR_PT_PHDR) {
            has_pt_phdr = 1;
            pt_phdr_vaddr = p->p_vaddr;
            pt_phdr_memsz = p->p_memsz;
            continue;
        }
        if (p->p_type != SR_PT_LOAD || p->p_memsz == 0) continue;
        if (out->nloads >= SR_MAX_LOADS) return SR_ERR_TOO_MANY_LOADS;
        if ((p->p_flags & (SR_PF_W | SR_PF_X)) == (SR_PF_W | SR_PF_X)) return SR_ERR_WX_SEGMENT;
        if (p->p_filesz > p->p_memsz) return SR_ERR_FILESZ_GT_MEMSZ;
        if (p->p_vaddr > UINT64_MAX - p->p_memsz) return SR_ERR_VADDR_OVERFLOW;
        if (p->p_offset > UINT64_MAX - p->p_filesz) return SR_ERR_OFF_OVERFLOW;
        if (p->p_offset + p->p_filesz > file_size) return SR_ERR_SEG_PAST_EOF;
        if (p->p_align > 1ULL && (p->p_align & (p->p_align - 1ULL)) != 0) return SR_ERR_BAD_ALIGN;
        if ((p->p_vaddr & mask) != (p->p_offset & mask)) return SR_ERR_PAGE_CONGRUENCE;
        if (p->p_align >= pgsz && ((p->p_vaddr & (p->p_align - 1ULL)) != (p->p_offset & (p->p_align - 1ULL)))) {
            return SR_ERR_PAGE_CONGRUENCE;
        }

        uint64_t lo = p->p_vaddr & ~mask;
        uint64_t end = p->p_vaddr + p->p_memsz;
        if (end > UINT64_MAX - mask) return SR_ERR_ALIGN_OVERFLOW;
        uint64_t hi = (end + mask) & ~mask;
        if (lo == 0 || hi <= lo || hi > SR_USER_VA_LIMIT) return SR_ERR_BAD_VA_RANGE;

        for (size_t j = 0; j < out->nloads; j++) {
            if (lo < out->loads[j].map_hi && out->loads[j].map_lo < hi) {
                return SR_ERR_PAGE_OVERLAP;
            }
        }

        StaticRunLoadSeg *dst = &out->loads[out->nloads++];
        dst->map_lo   = lo;
        dst->map_hi   = hi;
        dst->p_vaddr  = p->p_vaddr;
        dst->p_offset = p->p_offset;
        dst->p_filesz = p->p_filesz;
        dst->p_memsz  = p->p_memsz;
        dst->p_flags  = p->p_flags;
    }

    if (out->nloads == 0) return SR_ERR_NO_LOAD;

    /* Resolve AT_PHDR: prefer verified PT_PHDR covered by PT_LOAD, else PT_LOAD covering e_phoff */
    uint64_t at_phdr = 0;
    if (has_pt_phdr && pt_phdr_memsz >= ph_bytes) {
        for (size_t j = 0; j < out->nloads; j++) {
            uint64_t seg_end = out->loads[j].p_vaddr + out->loads[j].p_filesz;
            if (pt_phdr_vaddr >= out->loads[j].p_vaddr && pt_phdr_vaddr <= seg_end &&
                pt_phdr_memsz <= seg_end - pt_phdr_vaddr) {
                at_phdr = pt_phdr_vaddr;
                break;
            }
        }
    }
    if (at_phdr == 0) {
        for (size_t j = 0; j < out->nloads; j++) {
            if (eh->e_phoff >= out->loads[j].p_offset &&
                out->loads[j].p_filesz >= ph_bytes &&
                eh->e_phoff - out->loads[j].p_offset <= out->loads[j].p_filesz - ph_bytes) {
                at_phdr = out->loads[j].p_vaddr + (eh->e_phoff - out->loads[j].p_offset);
                break;
            }
        }
    }
    if (at_phdr == 0 && require_mapped_phdr) return SR_ERR_NO_AT_PHDR;

    /* Verify e_entry lies inside mapped code bytes of an executable PT_LOAD */
    int entry_ok = 0;
    for (size_t j = 0; j < out->nloads; j++) {
        if ((out->loads[j].p_flags & SR_PF_X) != 0 &&
            eh->e_entry >= out->loads[j].p_vaddr &&
            eh->e_entry < out->loads[j].p_vaddr + out->loads[j].p_filesz) {
            entry_ok = 1;
            break;
        }
    }
    if (!entry_ok) return SR_ERR_BAD_ENTRY;

    out->entry   = eh->e_entry;
    out->at_phdr = at_phdr;
    out->phent   = eh->e_phentsize;
    out->phnum   = eh->e_phnum;
    return SR_OK;
}

#ifdef STATIC_RUN_HOST_TEST
/* 宿主机 Fuzz / 单测入口：直接从内存缓冲解析 ELF64（对齐 06-F Harness 1） */
SR_HELPER int static_run_parse_elf_buf(const uint8_t *buf, size_t len,
                                       uint64_t pgsz, StaticRunElfPlan *out) {
    if (pgsz < 4096ULL || (pgsz & (pgsz - 1ULL)) != 0) return SR_ERR_BAD_PAGESZ;
    if (!buf || len < sizeof(StaticRunEhdr)) return SR_ERR_SHORT_EHDR;
    StaticRunEhdr eh;
    sr_memcpy(&eh, buf, sizeof(eh));
    int rc = static_run_validate_ehdr(&eh, (uint64_t)len);
    if (rc != SR_OK) return rc;
    StaticRunPhdr phdrs[SR_MAX_PHDRS];
    sr_memcpy(phdrs, buf + eh.e_phoff, (size_t)eh.e_phnum * sizeof(StaticRunPhdr));
    return static_run_plan_phdrs(&eh, phdrs, (uint64_t)len, pgsz, 1, out);
}
#endif

/* ---- Pure auxv filter & builder ---- */

SR_HELPER int static_run_is_passthrough_scalar_aux(uint64_t t) {
    return t == SR_AT_PAGESZ || t == SR_AT_CLKTCK ||
           t == SR_AT_HWCAP || t == SR_AT_HWCAP2 || t == SR_AT_HWCAP3 ||
           t == SR_AT_UID || t == SR_AT_EUID || t == SR_AT_GID || t == SR_AT_EGID ||
           t == SR_AT_SECURE || t == SR_AT_MINSIGSTKSZ ||
           t == SR_AT_DCACHEBSIZE || t == SR_AT_ICACHEBSIZE || t == SR_AT_UCACHEBSIZE;
}

/*
 * 重建目标进程的 auxv：
 *   - 剔除 AT_BASE、AT_EXECFD 及一切未在标量白名单内的未知项；
 *   - 仅当 vDSO 页对齐、无溢出且不与任何目标 PT_LOAD 重叠时透传 AT_SYSINFO_EHDR；
 *   - 保证写入 AT_PAGESZ / AT_PHDR / AT_PHENT / AT_PHNUM / AT_ENTRY / AT_FLAGS / AT_RANDOM / AT_EXECFN / AT_NULL。
 */
SR_HELPER int static_run_build_auxv(const StaticRunAuxv *old_auxv, size_t old_limit,
                                    const StaticRunAuxvIn *in,
                                    StaticRunAuxv *out_auxv, size_t out_cap,
                                    size_t *out_count) {
    if (!in || !out_auxv || !out_count || out_cap < 12) return -1;
    if (in->pgsz < 4096ULL || (in->pgsz & (in->pgsz - 1ULL)) != 0) return -1;

    uint64_t mask = in->pgsz - 1ULL;
    size_t n = 0;
    int saw_pagesz = 0;

    /* Reserve 12 trailing slots for AT_PAGESZ (if missing) + AT_SYSINFO_EHDR + 9 rewritten + AT_NULL */
    if (old_auxv) {
        for (size_t i = 0; i < old_limit && old_auxv[i].a_type != SR_AT_NULL; i++) {
            uint64_t t = old_auxv[i].a_type;
            uint64_t v = old_auxv[i].a_val;
            if (!static_run_is_passthrough_scalar_aux(t)) continue;
            if (n + 12 >= out_cap) break;
            if (t == SR_AT_PAGESZ) {
                if (saw_pagesz) continue;
                saw_pagesz = 1;
                v = in->pgsz;
            }
            out_auxv[n].a_type = t;
            out_auxv[n].a_val  = v;
            n++;
        }
    }

    if (!saw_pagesz) {
        out_auxv[n].a_type = SR_AT_PAGESZ;
        out_auxv[n].a_val  = in->pgsz;
        n++;
    }

    if (in->old_vdso != 0 && (in->old_vdso & mask) == 0 &&
        in->old_vdso <= UINT64_MAX - (in->pgsz * 2ULL)) {
        int vdso_ok = 1;
        uint64_t vdso_hi = in->old_vdso + (in->pgsz * 2ULL);
        for (size_t j = 0; j < in->nloads && in->loads; j++) {
            if (in->old_vdso < in->loads[j].map_hi && in->loads[j].map_lo < vdso_hi) {
                vdso_ok = 0;
                break;
            }
        }
        if (vdso_ok) {
            out_auxv[n].a_type = SR_AT_SYSINFO_EHDR;
            out_auxv[n].a_val  = in->old_vdso;
            n++;
        }
    }

    out_auxv[n].a_type = SR_AT_PHDR;    out_auxv[n].a_val = in->at_phdr;         n++;
    out_auxv[n].a_type = SR_AT_PHENT;   out_auxv[n].a_val = in->phent;           n++;
    out_auxv[n].a_type = SR_AT_PHNUM;   out_auxv[n].a_val = in->phnum;           n++;
    out_auxv[n].a_type = SR_AT_ENTRY;   out_auxv[n].a_val = in->entry;           n++;
    out_auxv[n].a_type = SR_AT_FLAGS;   out_auxv[n].a_val = 0;                   n++;
    out_auxv[n].a_type = SR_AT_RANDOM;  out_auxv[n].a_val = in->new_random_addr; n++;
    out_auxv[n].a_type = SR_AT_EXECFN;  out_auxv[n].a_val = in->new_execfn_addr; n++;
    if (in->new_platform_addr != 0) {
        out_auxv[n].a_type = SR_AT_PLATFORM;
        out_auxv[n].a_val  = in->new_platform_addr;
        n++;
    }
    if (in->new_base_platform_addr != 0) {
        out_auxv[n].a_type = SR_AT_BASE_PLATFORM;
        out_auxv[n].a_val  = in->new_base_platform_addr;
        n++;
    }
    out_auxv[n].a_type = SR_AT_NULL;    out_auxv[n].a_val = 0;                   n++;

    *out_count = n;
    return 0;
}

/* =========================================================================
 * Production AArch64 -nostdlib runtime (excluded under STATIC_RUN_HOST_TEST)
 * ========================================================================= */
#ifndef STATIC_RUN_HOST_TEST

/* ---- Linux AArch64 syscall numbers ---- */
#define NR_openat      56
#define NR_close       57
#define NR_read        63
#define NR_write       64
#define NR_pread64     67
#define NR_newfstatat  79
#define NR_fstat       80
#define NR_exit_group  94
#define NR_prctl       167
#define NR_getppid     173
#define NR_mmap        222
#define NR_mprotect    226
#define NR_getrandom   278

/* ---- Linux ABI constants ---- */
#define AT_FDCWD            (-100)
#define O_RDONLY            0
#define O_CLOEXEC           0x80000

#define PROT_NONE           0x0
#define PROT_READ           0x1
#define PROT_WRITE          0x2
#define PROT_EXEC           0x4

#define MAP_PRIVATE         0x02
#define MAP_ANONYMOUS       0x20
#define MAP_STACK           0x20000
#define MAP_FIXED_NOREPLACE 0x100000

#define PR_SET_PDEATHSIG    1
#define PR_SET_DUMPABLE     4
#define SIGKILL_NUM         9

#define EINTR_NUM           4
#define EEXIST_NUM          17
#define S_IFMT_MASK         0170000u
#define S_IFREG_VAL         0100000u

#define NEW_STACK_SIZE      (8ULL * 1024ULL * 1024ULL)
#define MAX_STACK_ENTRIES   65536ULL

/* AArch64 asm-generic struct stat (128 bytes) */
typedef struct {
    uint64_t st_dev;     /* 0 */
    uint64_t st_ino;     /* 8 */
    uint32_t st_mode;    /* 16 */
    uint32_t st_nlink;   /* 20 */
    uint32_t st_uid;     /* 24 */
    uint32_t st_gid;     /* 28 */
    uint64_t st_rdev;    /* 32 */
    uint64_t __pad1;     /* 40 */
    int64_t  st_size;    /* 48 */
    uint8_t  _rest[72];  /* 56..128 */
} linux_stat_t;

_Static_assert(sizeof(linux_stat_t) == 128, "AArch64 struct stat must be 128 bytes");

/* ---- Compiler-emitted freestanding memcpy/memset fallbacks ---- */
__attribute__((used))
void *memcpy(void *dst, const void *src, size_t n) {
    sr_memcpy(dst, src, n);
    return dst;
}

__attribute__((used))
void *memset(void *dst, int c, size_t n) {
    sr_memset(dst, c, n);
    return dst;
}

/* ---- Raw AArch64 syscalls ---- */
static inline long sc6(long n, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc 0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory");
    return x0;
}

static inline long sc1(long n, long a0) { return sc6(n, a0, 0, 0, 0, 0, 0); }
static inline long sc2(long n, long a0, long a1) { return sc6(n, a0, a1, 0, 0, 0, 0); }
static inline long sc3(long n, long a0, long a1, long a2) { return sc6(n, a0, a1, a2, 0, 0, 0); }
static inline long sc4(long n, long a0, long a1, long a2, long a3) { return sc6(n, a0, a1, a2, a3, 0, 0); }
static inline long sc5(long n, long a0, long a1, long a2, long a3, long a4) { return sc6(n, a0, a1, a2, a3, a4, 0); }

static void write_str(int fd, const char *s) {
    size_t n = sr_slen(s);
    while (n > 0) {
        long w = sc3(NR_write, fd, (long)s, (long)n);
        if (w == -EINTR_NUM) continue;
        if (w <= 0) break;
        s += (size_t)w;
        n -= (size_t)w;
    }
}

static void write_hex(int fd, uint64_t v) {
    char buf[19];
    buf[0] = '0';
    buf[1] = 'x';
    for (int i = 0; i < 16; i++) {
        uint8_t nib = (uint8_t)((v >> ((15 - i) * 4)) & 0xf);
        buf[2 + i] = (char)(nib < 10 ? ('0' + nib) : ('a' + (nib - 10)));
    }
    buf[18] = '\0';
    write_str(fd, buf);
}

__attribute__((noreturn))
static void die(int code, const char *msg) {
    write_str(2, msg);
    sc1(NR_exit_group, code);
    for (;;) {}
}

static int pread_full(int fd, void *buf, size_t len, uint64_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        long r = sc4(NR_pread64, fd, (long)(p + got), (long)(len - got), (long)(off + got));
        if (r == -EINTR_NUM) continue;
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int parse_hex_u64(const char *s, size_t *pos, uint64_t *out) {
    uint64_t v = 0;
    size_t start = *pos;
    for (;;) {
        char c = s[*pos];
        uint64_t d;
        if (c >= '0' && c <= '9') d = (uint64_t)(c - '0');
        else if (c >= 'a' && c <= 'f') d = (uint64_t)(10 + (c - 'a'));
        else if (c >= 'A' && c <= 'F') d = (uint64_t)(10 + (c - 'A'));
        else break;
        v = (v << 4) | d;
        (*pos)++;
    }
    if (*pos == start) return -1;
    *out = v;
    return 0;
}

static void dump_overlapping_maps(uint64_t lo, uint64_t hi) {
    int fd = (int)sc4(NR_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return;
    char buf[4096];
    char line[512];
    size_t lpos = 0;
    for (;;) {
        long n = sc3(NR_read, fd, (long)buf, sizeof(buf));
        if (n == -EINTR_NUM) continue;
        if (n <= 0) break;
        for (long i = 0; i < n; i++) {
            char c = buf[i];
            if (c == '\n') {
                line[lpos] = '\0';
                size_t p = 0;
                uint64_t mlo = 0, mhi = 0;
                if (parse_hex_u64(line, &p, &mlo) == 0 && line[p] == '-') {
                    p++;
                    if (parse_hex_u64(line, &p, &mhi) == 0) {
                        if (mlo < hi && lo < mhi) {
                            write_str(2, "  overlap VMA: ");
                            write_str(2, line);
                            write_str(2, "\n");
                        }
                    }
                }
                lpos = 0;
            } else if (lpos + 1 < sizeof(line)) {
                line[lpos++] = c;
            }
        }
    }
    sc1(NR_close, fd);
}

__attribute__((noreturn))
static void jump_to_entry(uint64_t entry, uint64_t new_sp) {
    /* x16 is the ARM64 BTI-compatible indirect branch register (PSTATE.BTYPE = 01) */
    register uint64_t r_entry __asm__("x16") = entry;
    register uint64_t r_sp    __asm__("x17") = new_sp;
    __asm__ volatile(
        "mov sp, %[nsp]\n"
        "mov x0, xzr\n"
        "mov x1, xzr\n"
        "mov x2, xzr\n"
        "mov x3, xzr\n"
        "mov x4, xzr\n"
        "mov x5, xzr\n"
        "mov x6, xzr\n"
        "mov x7, xzr\n"
        "mov x8, xzr\n"
        "mov x9, xzr\n"
        "mov x10, xzr\n"
        "mov x11, xzr\n"
        "mov x12, xzr\n"
        "mov x13, xzr\n"
        "mov x14, xzr\n"
        "mov x15, xzr\n"
        "mov x17, xzr\n"
        "mov x18, xzr\n"
        "mov x19, xzr\n"
        "mov x20, xzr\n"
        "mov x21, xzr\n"
        "mov x22, xzr\n"
        "mov x23, xzr\n"
        "mov x24, xzr\n"
        "mov x25, xzr\n"
        "mov x26, xzr\n"
        "mov x27, xzr\n"
        "mov x28, xzr\n"
        "mov x29, xzr\n"
        "mov x30, xzr\n"
        "br %[ent]\n"
        :
        : [ent] "r"(r_entry), [nsp] "r"(r_sp)
        : "memory"
    );
    __builtin_unreachable();
}

__attribute__((used))
void static_run_main(uint64_t *orig_sp) {
    uint64_t argc = orig_sp[0];
    char **argv = (char **)(orig_sp + 1);
    char **envp = argv + argc + 1;

    size_t envc = 0;
    while (envp[envc]) envc++;
    StaticRunAuxv *auxv = (StaticRunAuxv *)(envp + envc + 1);

    /* 1. Extract runtime page size and old auxv metadata */
    uint64_t pgsz = 4096ULL;
    uint64_t old_vdso = 0;
    const char *old_platform = 0;
    const char *old_base_platform = 0;
    const uint8_t *old_random = 0;

    for (size_t i = 0; i < 256 && auxv[i].a_type != SR_AT_NULL; i++) {
        uint64_t t = auxv[i].a_type;
        uint64_t v = auxv[i].a_val;
        if (t == SR_AT_PAGESZ && v >= 4096ULL && (v & (v - 1ULL)) == 0) pgsz = v;
        else if (t == SR_AT_SYSINFO_EHDR) old_vdso = v;
        else if (t == SR_AT_PLATFORM) old_platform = (const char *)v;
        else if (t == SR_AT_BASE_PLATFORM) old_base_platform = (const char *)v;
        else if (t == SR_AT_RANDOM) old_random = (const uint8_t *)v;
    }
    uint64_t rt_mask = pgsz - 1ULL;
    /* Enforce at least 16KB congruence & non-overlap on all devices (4KB & 16KB alike) */
    uint64_t check_pgsz = (pgsz < SR_MIN_ENFORCE_PGSZ) ? SR_MIN_ENFORCE_PGSZ : pgsz;

    /* 2. Resolve launch mode (explicit --ccapp-static-exec vs implicit arg0 symlink) */
    StaticRunLaunch launch;
    int lrc = static_run_resolve_launch(argc, argv, envp, &launch);
    if (lrc != 0) {
        if (lrc == 101) die(101, "static-run: usage: --ccapp-static-exec <abs_elf> -- <argv0> [args...]\n");
        if (lrc == 102) die(102, "static-run: missing or invalid STATIC_RUN_TARGET_ELF for arg0 mode\n");
        if (lrc == 103) die(103, "static-run: target ELF must be a clean absolute path\n");
        die(100, "static-run: empty argv\n");
    }

    char norm_target[SR_PATH_MAX];
    if (static_run_normalize_abs_path(launch.target_elf, norm_target, sizeof(norm_target)) < 0) {
        die(103, "static-run: target ELF path invalid or too long\n");
    }

    /* 3. Early PDEATHSIG + CCAPP_EXPECTED_PPID guard (close orphan race before mapping) */
    sc5(NR_prctl, PR_SET_PDEATHSIG, SIGKILL_NUM, 0, 0, 0);
    const char *exp_ppid_env = sr_find_env(envp, "CCAPP_EXPECTED_PPID=");
    if (exp_ppid_env && exp_ppid_env[0] != '\0') {
        int32_t exp_ppid = 0;
        if (static_run_parse_expected_ppid(exp_ppid_env, &exp_ppid) != 0) {
            die(115, "static-run: invalid CCAPP_EXPECTED_PPID\n");
        }
        long cur_ppid = sc1(NR_getppid, 0);
        if (cur_ppid != (long)exp_ppid) {
            sc1(NR_exit_group, 127);
            for (;;) {}
        }
    }

    /* 4. Open /proc/self/exe and target ELF; strictly block self-recursion by (st_dev, st_ino) */
    int self_fd = (int)sc4(NR_openat, AT_FDCWD, (long)"/proc/self/exe", O_RDONLY | O_CLOEXEC, 0);
    if (self_fd < 0) die(111, "static-run: open /proc/self/exe failed\n");

    int tgt_fd = (int)sc4(NR_openat, AT_FDCWD, (long)norm_target, O_RDONLY | O_CLOEXEC, 0);
    if (tgt_fd < 0) {
        sc1(NR_close, self_fd);
        die(111, "static-run: open target ELF failed\n");
    }

    linux_stat_t self_st, tgt_st;
    if (sc2(NR_fstat, self_fd, (long)&self_st) < 0 || sc2(NR_fstat, tgt_fd, (long)&tgt_st) < 0) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        die(111, "static-run: fstat failed\n");
    }
    if ((tgt_st.st_mode & S_IFMT_MASK) != S_IFREG_VAL || tgt_st.st_size < (int64_t)sizeof(StaticRunEhdr)) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        die(111, "static-run: target is not a valid regular file\n");
    }

    StaticRunFileId self_id = { self_st.st_dev, self_st.st_ino };
    StaticRunFileId tgt_id  = { tgt_st.st_dev,  tgt_st.st_ino  };
    if (static_run_same_file_id(self_id, tgt_id)) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        die(126, "static-run: recursion blocked (target == /proc/self/exe)\n");
    }
    /* Also check loader argv[0] inode (essential when launched via /system/bin/linker64) */
    if (launch.loader_argv0 && launch.loader_argv0[0] != '\0') {
        linux_stat_t a0_st;
        if (sc4(NR_newfstatat, AT_FDCWD, (long)launch.loader_argv0, (long)&a0_st, 0) == 0) {
            StaticRunFileId a0_id = { a0_st.st_dev, a0_st.st_ino };
            if (static_run_same_file_id(a0_id, tgt_id)) {
                sc1(NR_close, tgt_fd);
                sc1(NR_close, self_fd);
                die(126, "static-run: recursion blocked (target == loader argv[0])\n");
            }
        }
    }

    /* 5. Read and validate ELF64 header + Program Header table */
    StaticRunEhdr eh;
    if (pread_full(tgt_fd, &eh, sizeof(eh), 0) < 0) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        die(114, "static-run: read ELF header failed\n");
    }
    int eh_rc = static_run_validate_ehdr(&eh, (uint64_t)tgt_st.st_size);
    if (eh_rc != SR_OK) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        die(114, "static-run: invalid ELF64 AArch64 ET_EXEC header\n");
    }

    uint64_t ph_bytes = (uint64_t)eh.e_phnum * sizeof(StaticRunPhdr);
    StaticRunPhdr phdrs[SR_MAX_PHDRS];
    if (pread_full(tgt_fd, phdrs, (size_t)ph_bytes, eh.e_phoff) < 0) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        die(114, "static-run: read program headers failed\n");
    }

    StaticRunElfPlan plan;
    int plan_rc = static_run_plan_phdrs(&eh, phdrs, (uint64_t)tgt_st.st_size, check_pgsz, 0, &plan);
    if (plan_rc != SR_OK) {
        sc1(NR_close, tgt_fd);
        sc1(NR_close, self_fd);
        if (plan_rc == SR_ERR_PAGE_CONGRUENCE) {
            die(112, "static-run: target ELF not aligned to 16KB page size (relink with -Wl,-z,max-page-size=16384)\n");
        }
        if (plan_rc == SR_ERR_PAGE_OVERLAP) {
            die(113, "static-run: PT_LOAD segments overlap at 16KB page granularity (relink with -Wl,-z,max-page-size=16384)\n");
        }
        if (plan_rc == SR_ERR_PT_INTERP) die(114, "static-run: PT_INTERP forbidden for static loader\n");
        if (plan_rc == SR_ERR_WX_SEGMENT) die(114, "static-run: W+X PT_LOAD forbidden\n");
        if (plan_rc == SR_ERR_EXEC_STACK) die(114, "static-run: executable PT_GNU_STACK forbidden\n");
        die(114, "static-run: ELF program header validation failed\n");
    }

    /* 6. Map all PT_LOAD segments with MAP_FIXED_NOREPLACE + .bss tail zeroing (never lock RELRO) */
    for (size_t j = 0; j < plan.nloads; j++) {
        const StaticRunLoadSeg *s = &plan.loads[j];
        int prot = 0;
        if (s->p_flags & SR_PF_R) prot |= PROT_READ;
        if (s->p_flags & SR_PF_W) prot |= PROT_WRITE;
        if (s->p_flags & SR_PF_X) prot |= PROT_EXEC;

        uint64_t va_lo = s->p_vaddr & ~rt_mask;
        uint64_t file_lo = s->p_offset & ~rt_mask;
        uint64_t file_end_va = s->p_vaddr + s->p_filesz;
        uint64_t file_map_hi = (s->p_filesz > 0) ? ((file_end_va + rt_mask) & ~rt_mask) : va_lo;
        uint64_t mem_map_hi = ((s->p_vaddr + s->p_memsz) + rt_mask) & ~rt_mask;

        if (s->p_filesz > 0) {
            int need_zero = ((s->p_memsz > s->p_filesz) || ((s->p_flags & SR_PF_W) != 0)) &&
                            ((file_end_va & rt_mask) != 0);
            int init_prot = need_zero ? (PROT_READ | PROT_WRITE) : prot;
            long r = sc6(NR_mmap, (long)va_lo, (long)(file_map_hi - va_lo), init_prot,
                         MAP_PRIVATE | MAP_FIXED_NOREPLACE, tgt_fd, (long)file_lo);
            if (r < 0 || (uint64_t)r != va_lo) {
                write_str(2, "static-run: mmap PT_LOAD failed at ");
                write_hex(2, va_lo);
                write_str(2, " - ");
                write_hex(2, file_map_hi);
                write_str(2, "\n");
                if (r == -EEXIST_NUM) dump_overlapping_maps(va_lo, file_map_hi);
                sc1(NR_close, tgt_fd);
                sc1(NR_close, self_fd);
                die(110, "static-run: VA collision or mmap error\n");
            }
            if (need_zero) {
                sr_memset((void *)file_end_va, 0, (size_t)(file_map_hi - file_end_va));
                if (init_prot != prot) {
                    if (sc3(NR_mprotect, (long)va_lo, (long)(file_map_hi - va_lo), prot) < 0) {
                        sc1(NR_close, tgt_fd);
                        sc1(NR_close, self_fd);
                        die(110, "static-run: mprotect after bss zero failed\n");
                    }
                }
            }
        }
        if (mem_map_hi > file_map_hi) {
            long r = sc6(NR_mmap, (long)file_map_hi, (long)(mem_map_hi - file_map_hi), prot,
                         MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
            if (r < 0 || (uint64_t)r != file_map_hi) {
                write_str(2, "static-run: mmap BSS failed at ");
                write_hex(2, file_map_hi);
                write_str(2, " - ");
                write_hex(2, mem_map_hi);
                write_str(2, "\n");
                if (r == -EEXIST_NUM) dump_overlapping_maps(file_map_hi, mem_map_hi);
                sc1(NR_close, tgt_fd);
                sc1(NR_close, self_fd);
                die(110, "static-run: BSS VA collision or mmap error\n");
            }
        }
    }

    /* Fallback AT_PHDR anonymous read-only page if phdrs not inside any PT_LOAD */
    uint64_t at_phdr = plan.at_phdr;
    if (at_phdr == 0) {
        uint64_t ph_page_sz = (ph_bytes + rt_mask) & ~rt_mask;
        long r = sc6(NR_mmap, 0, (long)ph_page_sz, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (r < 0) {
            sc1(NR_close, tgt_fd);
            sc1(NR_close, self_fd);
            die(110, "static-run: mmap fallback AT_PHDR failed\n");
        }
        sr_memcpy((void *)r, phdrs, (size_t)ph_bytes);
        if (sc3(NR_mprotect, r, (long)ph_page_sz, PROT_READ) < 0) {
            sc1(NR_close, tgt_fd);
            sc1(NR_close, self_fd);
            die(110, "static-run: mprotect fallback AT_PHDR failed\n");
        }
        at_phdr = (uint64_t)r;
    }

    /* 7. Explicitly close all loader FDs BEFORE jumping (userspace jump does not trigger O_CLOEXEC) */
    sc1(NR_close, tgt_fd);
    sc1(NR_close, self_fd);

    /* 8. Allocate fresh target stack (8 MiB with 1-page PROT_NONE bottom guard) */
    long stk_raw = sc6(NR_mmap, 0, (long)NEW_STACK_SIZE, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_STACK, -1, 0);
    if (stk_raw < 0) die(110, "static-run: mmap new stack failed\n");
    sc3(NR_mprotect, stk_raw, (long)pgsz, PROT_NONE);

    uint64_t stk_lo = (uint64_t)stk_raw + pgsz;
    uint64_t stk_cur = (uint64_t)stk_raw + NEW_STACK_SIZE;

    /* 8a. Generate 16-byte AT_RANDOM */
    stk_cur -= 16ULL;
    stk_cur &= ~15ULL;
    uint64_t new_random_addr = stk_cur;
    long gr = -1;
    for (int tries = 0; tries < 8; tries++) {
        gr = sc3(NR_getrandom, (long)new_random_addr, 16, 0);
        if (gr != -EINTR_NUM) break;
    }
    if (gr != 16) {
        if (old_random) sr_memcpy((void *)new_random_addr, old_random, 16);
        else sr_memset((void *)new_random_addr, 0x5a, 16);
    }

    /* 8b. Deep-copy AT_EXECFN, AT_PLATFORM, AT_BASE_PLATFORM onto new stack */
    size_t execfn_len = sr_slen(norm_target) + 1;
    if (stk_cur < stk_lo + execfn_len) die(110, "static-run: stack overflow\n");
    stk_cur -= execfn_len;
    uint64_t new_execfn_addr = stk_cur;
    sr_memcpy((void *)new_execfn_addr, norm_target, execfn_len);

    uint64_t new_platform_addr = 0;
    if (old_platform) {
        size_t n = sr_slen(old_platform) + 1;
        if (stk_cur < stk_lo + n) die(110, "static-run: stack overflow\n");
        stk_cur -= n;
        new_platform_addr = stk_cur;
        sr_memcpy((void *)new_platform_addr, old_platform, n);
    }

    uint64_t new_base_platform_addr = 0;
    if (old_base_platform) {
        size_t n = sr_slen(old_base_platform) + 1;
        if (stk_cur < stk_lo + n) die(110, "static-run: stack overflow\n");
        stk_cur -= n;
        new_base_platform_addr = stk_cur;
        sr_memcpy((void *)new_base_platform_addr, old_base_platform, n);
    }

    /* 8c. Inject STATIC_RUN_TARGET_ELF=<norm_target> and strip old STATIC_RUN_TARGET_ELF / CCAPP_EXPECTED_PPID */
    const char *tgt_env_prefix = "STATIC_RUN_TARGET_ELF=";
    const char *ppid_env_prefix = "CCAPP_EXPECTED_PPID=";
    size_t tgt_prefix_len = sr_slen(tgt_env_prefix);
    size_t injected_len = tgt_prefix_len + execfn_len;
    if (stk_cur < stk_lo + injected_len) die(110, "static-run: stack overflow\n");
    stk_cur -= injected_len;
    uint64_t injected_env_addr = stk_cur;
    sr_memcpy((void *)injected_env_addr, tgt_env_prefix, tgt_prefix_len);
    sr_memcpy((void *)(injected_env_addr + tgt_prefix_len), norm_target, execfn_len);

    if (launch.target_argc > MAX_STACK_ENTRIES || envc > MAX_STACK_ENTRIES) {
        die(110, "static-run: argv/envp count exceeds limit\n");
    }
    size_t kept_envc = 0;
    for (size_t i = 0; i < envc; i++) {
        if (!sr_starts_with(envp[i], tgt_env_prefix) &&
            !sr_starts_with(envp[i], ppid_env_prefix)) {
            kept_envc++;
        }
    }
    size_t new_envc = kept_envc + 1;

    /* 8d. Build filtered new_auxv */
    StaticRunAuxv new_aux[SR_MAX_AUXV];
    size_t naux = 0;
    StaticRunAuxvIn aux_in;
    aux_in.pgsz = pgsz;
    aux_in.old_vdso = old_vdso;
    aux_in.at_phdr = at_phdr;
    aux_in.phent = plan.phent;
    aux_in.phnum = plan.phnum;
    aux_in.entry = plan.entry;
    aux_in.new_random_addr = new_random_addr;
    aux_in.new_execfn_addr = new_execfn_addr;
    aux_in.new_platform_addr = new_platform_addr;
    aux_in.new_base_platform_addr = new_base_platform_addr;
    aux_in.loads = plan.loads;
    aux_in.nloads = plan.nloads;

    if (static_run_build_auxv(auxv, 256, &aux_in, new_aux, SR_MAX_AUXV, &naux) != 0) {
        die(110, "static-run: auxv build failed\n");
    }

    /* 8e. Copy argv & envp strings onto new stack with overflow checks */
    uint64_t avail_bytes = (stk_cur > stk_lo + 4096ULL) ? (stk_cur - stk_lo - 4096ULL) : 0;
    size_t str_bytes = 0;
    for (uint64_t i = 0; i < launch.target_argc; i++) {
        size_t n = sr_slen(launch.target_argv[i]) + 1;
        if (n > avail_bytes - str_bytes) die(110, "static-run: argv exceeds stack capacity\n");
        str_bytes += n;
    }
    for (size_t i = 0; i < envc; i++) {
        if (sr_starts_with(envp[i], tgt_env_prefix) || sr_starts_with(envp[i], ppid_env_prefix)) continue;
        size_t n = sr_slen(envp[i]) + 1;
        if (n > avail_bytes - str_bytes) die(110, "static-run: envp exceeds stack capacity\n");
        str_bytes += n;
    }

    size_t frame_words = 1 + (size_t)(launch.target_argc + 1) + (new_envc + 1) + (naux * 2);
    size_t frame_bytes = frame_words * sizeof(uint64_t);
    if (frame_bytes + 64 > avail_bytes - str_bytes) {
        die(110, "static-run: initial stack frame exceeds stack capacity\n");
    }

    uint64_t str_base = stk_cur - str_bytes;
    uint64_t frame_top = str_base & ~15ULL;
    uint64_t new_sp = (frame_top - frame_bytes) & ~15ULL; /* Strict 16-byte AAPCS64 alignment */

    uint64_t *wp = (uint64_t *)new_sp;
    uint64_t sptr = str_base;

    *wp++ = launch.target_argc;
    for (uint64_t i = 0; i < launch.target_argc; i++) {
        size_t n = sr_slen(launch.target_argv[i]) + 1;
        sr_memcpy((void *)sptr, launch.target_argv[i], n);
        *wp++ = sptr;
        sptr += n;
    }
    *wp++ = 0; /* argv NULL */

    for (size_t i = 0; i < envc; i++) {
        if (sr_starts_with(envp[i], tgt_env_prefix) || sr_starts_with(envp[i], ppid_env_prefix)) continue;
        size_t n = sr_slen(envp[i]) + 1;
        sr_memcpy((void *)sptr, envp[i], n);
        *wp++ = sptr;
        sptr += n;
    }
    *wp++ = injected_env_addr;
    *wp++ = 0; /* envp NULL */

    for (size_t i = 0; i < naux; i++) {
        *wp++ = new_aux[i].a_type;
        *wp++ = new_aux[i].a_val;
    }

    /* 9. Security hardening BEFORE jumping: PR_SET_DUMPABLE=0 (fail-closed default) */
    int nodump = 1;
    const char *nodump_env = sr_find_env(envp, "CCAPP_NODUMP=");
    (void)static_run_parse_nodump(nodump_env, &nodump);
    if (nodump) {
        sc5(NR_prctl, PR_SET_DUMPABLE, 0, 0, 0, 0);
    }

    jump_to_entry(plan.entry, new_sp);
}

__attribute__((naked, used))
void _start(void) {
    __asm__ volatile(
        "mov x0, sp\n"
        "bl static_run_main\n"
        "brk #0\n"
    );
}

#endif /* STATIC_RUN_HOST_TEST */
