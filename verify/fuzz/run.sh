#!/bin/sh
# Reproducible defensive fuzzing & parser robustness audit runner for HachiNeo.
# Compiles all temporary binaries/corpora into FUZZ_SCRATCH (never /tmp).
# Does not modify any production source or existing test files.
set -eu

DIR=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$DIR/../.." && pwd)
SCRATCH="${FUZZ_SCRATCH:-${XDG_CACHE_HOME:-$HOME/.cache}/hachineo-verify/fuzz}"

C_RUNS="${FUZZ_C_RUNS:-250000}"
JAVA_ITERS="${FUZZ_JAVA_ITERS:-60000}"
CFLAGS="-O1 -g -U_FORTIFY_SOURCE -fsanitize=fuzzer,address,undefined -fno-omit-frame-pointer"

mkdir -p "$SCRATCH"

echo "================================================================"
echo " HachiNeo Defensive Fuzzing & Parser Robustness Suite"
echo " REPO=$REPO"
echo " SCRATCH=$SCRATCH"
echo " C_RUNS=$C_RUNS | JAVA_ITERS=$JAVA_ITERS/target"
echo "================================================================"

echo ""
echo ">>> [A] C Helper Libraries (Clang libFuzzer + ASan + UBSan)"
HAVE_LIBFUZZER=0
if printf '#include <stddef.h>\n#include <stdint.h>\nint LLVMFuzzerTestOneInput(const uint8_t *d, size_t s){(void)d;(void)s;return 0;}\n' \
    | clang -x c - $CFLAGS -o "$SCRATCH/probe_libfuzzer" >/dev/null 2>&1; then
  HAVE_LIBFUZZER=1
  rm -f "$SCRATCH/probe_libfuzzer"
fi

if [ "$HAVE_LIBFUZZER" -eq 1 ]; then
  clang $CFLAGS "$DIR/fuzz_exec_shim.c" -o "$SCRATCH/fuzz_exec_shim_glibc"
  clang $CFLAGS -DBIONIC "$DIR/fuzz_exec_shim.c" -o "$SCRATCH/fuzz_exec_shim_bionic"
  clang $CFLAGS "$DIR/fuzz_loader_run.c" -o "$SCRATCH/fuzz_loader_run"
  clang $CFLAGS "$DIR/fuzz_ptyhost.c" -o "$SCRATCH/fuzz_ptyhost"
  clang $CFLAGS "$DIR/fuzz_seccomp_enosys_run.c" -o "$SCRATCH/fuzz_seccomp_enosys_run"
  clang $CFLAGS -Wall -Wextra -Werror "$DIR/fuzz_static_run_elf.c" -o "$SCRATCH/fuzz_static_run_elf"
  clang $CFLAGS -Wall -Wextra -Werror "$DIR/fuzz_static_run_auxv.c" -o "$SCRATCH/fuzz_static_run_auxv"
  clang $CFLAGS -Wall -Wextra -Werror "$DIR/fuzz_static_run_env.c" -o "$SCRATCH/fuzz_static_run_env"
  clang $CFLAGS -Wall -Wextra -Werror "$DIR/fuzz_static_run_argv.c" -o "$SCRATCH/fuzz_static_run_argv"

  for tgt in fuzz_exec_shim_glibc fuzz_exec_shim_bionic fuzz_loader_run fuzz_ptyhost fuzz_seccomp_enosys_run \
             fuzz_static_run_elf fuzz_static_run_auxv fuzz_static_run_env fuzz_static_run_argv; do
    mkdir -p "$SCRATCH/corpus_$tgt"
    echo "--- Running $tgt ($C_RUNS runs) ---"
    if ASAN_OPTIONS=detect_leaks=0 UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
        "$SCRATCH/$tgt" "$SCRATCH/corpus_$tgt" \
        -runs="$C_RUNS" -timeout=10 -print_final_stats=1 \
        -artifact_prefix="$SCRATCH/art_${tgt}_" \
        >"$SCRATCH/log_${tgt}.txt" 2>&1; then
      grep -E "DONE |Done |stat::number_of_executed_units|stat::average_exec_per_sec|stat::peak_rss_mb" \
        "$SCRATCH/log_${tgt}.txt" | tail -n 8
    else
      echo "FAIL: $tgt crashed or timed out!"
      tail -n 50 "$SCRATCH/log_${tgt}.txt"
      exit 1
    fi
  done
else
  echo "NOTE: libFuzzer runtime unavailable; running 4 static-run harnesses in FUZZ_STANDALONE + ASan + UBSan mode"
  for tgt in fuzz_static_run_elf fuzz_static_run_auxv fuzz_static_run_env fuzz_static_run_argv; do
    clang -O1 -g -U_FORTIFY_SOURCE -DFUZZ_STANDALONE -fsanitize=address,undefined -fno-omit-frame-pointer \
      -Wall -Wextra -Werror "$DIR/${tgt}.c" -o "$SCRATCH/${tgt}_standalone"
    ASAN_OPTIONS=detect_leaks=0:abort_on_error=1 UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
      "$SCRATCH/${tgt}_standalone"
  done
fi

echo ""
echo "--- Running Static-Run 12 Negative Security Cases (ASan + UBSan) ---"
clang -O1 -g -U_FORTIFY_SOURCE -fsanitize=address,undefined -fno-omit-frame-pointer -Wall -Wextra -Werror \
  "$DIR/test_static_run_negative.c" -o "$SCRATCH/test_static_run_negative"
ASAN_OPTIONS=detect_leaks=0:abort_on_error=1:handle_segv=1 UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
  "$SCRATCH/test_static_run_negative"

echo ""
echo "--- Running C ABI & Boundary Probes (ASan + UBSan) ---"
clang -O1 -g -U_FORTIFY_SOURCE -fsanitize=address,undefined -fno-omit-frame-pointer \
  "$DIR/probe_c_boundaries.c" -o "$SCRATCH/probe_c_boundaries"
ASAN_OPTIONS=detect_leaks=0:abort_on_error=1:handle_segv=1 UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
  "$SCRATCH/probe_c_boundaries" 2>"$SCRATCH/probe_c_stderr.txt"
grep -E "SUMMARY:" "$SCRATCH/probe_c_stderr.txt" || true

echo ""
echo ">>> [B] Java Pure-JVM Parsers (MiniJson / StreamEventCodec / DrawerCodec / LiveStatusCodec)"
JOUT="$SCRATCH/java_classes"
rm -rf "$JOUT" && mkdir -p "$JOUT"
UI_PURE_SRCS=$(find "$REPO/android/java/ha/chi/neo/ui/model" "$REPO/android/java/ha/chi/neo/ui/store" -name '*.java')
javac --release 17 -nowarn -d "$JOUT" $UI_PURE_SRCS "$DIR/JavaParserFuzzer.java"
java -cp "$JOUT" -Dfuzz.iters="$JAVA_ITERS" JavaParserFuzzer

echo ""
echo ">>> [C] Node.js Parsers (sched.mjs / inlineimg.mjs / inlinemedia.mjs / transcript.mjs / cc-guard.mjs)"
rm -rf "$SCRATCH/node_home" && mkdir -p "$SCRATCH/node_home/workspace"
CCAPP_TEST=1 CCAPP_HOME="$SCRATCH/node_home" CCAPP_WORKSPACE="$SCRATCH/node_home/workspace" \
  node "$DIR/fuzz_node_parsers.mjs"

echo ""
echo "================================================================"
echo " Suite finished cleanly (see FINDINGS lines above)."
echo "================================================================"
