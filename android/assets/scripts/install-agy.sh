#!/bin/bash
# ─────────────────────────────────────────────────────────────────────
#  install-agy.sh —— 安装或更新官方 Antigravity CLI (agy)
#  逻辑在旁边的 install-agy.mjs，这里给 Android 宿主与终端留统一入口。
# ─────────────────────────────────────────────────────────────────────
SELF="$(cd "$(dirname "$0")" && pwd)/install-agy.mjs"
if [ "$CCAPP_EXEC" = "loader" ] && [ -n "$CCAPP_LOADER_BIN" ] && [ -e "$CCAPP_LOADER_BIN/node" ]; then
  exec "$CCAPP_LOADER_BIN/node" "$SELF" "$@"
fi
if [ -n "$PREFIX" ] && [ -f "$PREFIX/bin/node" ]; then
  if [ "$CCAPP_EXEC" = "loader" ] && [ -z "$LD_PRELOAD" ] && [ -e /system/bin/linker64 ]; then
    exec /system/bin/linker64 "$PREFIX/bin/node" "$SELF" "$@"
  fi
  exec "$PREFIX/bin/node" "$SELF" "$@"
fi
exec node "$SELF" "$@"
