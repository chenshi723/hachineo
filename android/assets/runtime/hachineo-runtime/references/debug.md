# 信号崩溃、调试与特权边界

## 适用条件
排查 `SIGSYS`（退出码 159）、`SIGILL`（退出码 132）、`gdb` 断点失败、Sanitizer 崩溃或 `priv` 路径不可见问题时参考。

## 如何检查
- 基础自检：`cccodroid-selftest -q`（仅列出失败项）
- 检查指令崩溃点：`gdb -batch -ex run -ex 'x/i $pc' ./程序`（若停在 `z` 寄存器 / `ptrue` / `whilelt`，多为 SVE 指令）
- 检查特权桥状态：`priv --status`

## 处理原则
- **SIGSYS (159)**：动态链接 glibc 程序已自动预加载 seccomp 兼容垫片；若静态二进制（如静态 Go 程序）部分子命令触发 SIGSYS，用 `enosys-run <程序> [参数]`（含子进程加 `-f`，诊断加 `-v`）运行。
- **gdb 断点失败**：`$SHELL` 指向应用包装器会导致 PIE 重定位基址丢失；启动 gdb 时用 `SHELL=/bin/sh gdb …`、`env -u SHELL gdb …` 或 `(gdb) set startup-with-shell off`。
- **Sanitizer 限制**：禁止 `ASAN_OPTIONS=detect_leaks=1`、`-fsanitize=leak` 与 `-fsanitize=thread`；内存越界调试使用 `-fsanitize=address`。
- **priv 边界**：`priv` 以 shell 身份（uid 2000）运行，无法访问应用私有目录（0700）。需要执行的脚本或交付物必须先复制到共享目录再调用 `priv`；若未授权，如实提示用户在应用设置页处理，不反复重试。

## 验收
复跑触发失败的最小命令，确认退出码与输出恢复正常，不再产生未预期信号终止。
