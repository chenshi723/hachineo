# 编译、链接与依赖（Android arm64）

## 适用条件
在本机编译 C/C++、Node 原生模块、Python 扩展或打包 Android APK 时参考。

## 如何检查
- 核实编译器与工具链：`command -v clang cmake ninja make cargo go java javac`
- 核实 CPU 是否开放 SVE：`grep -qw sve /proc/cpuinfo && echo sve-on || echo sve-off`
- 估算安全并行数：`cc-mem jobs`（只计算并行度，不会清理其他应用）

## 处理原则
- **工作区限制**：安装依赖、建软链、编译和执行必须在应用私有工作区内进行；`/sdcard` 下禁止编译和 `npm install`。
- **C/C++ 动态链接**：本机无静态 libc，禁止 `-static`；库在 `$PREFIX/lib`，头文件在 `$PREFIX/include`。
- **规避 SVE 非法指令**：若内核未开放 SVE，禁止 `-march=native`、`-mcpu=native`、`-mcpu=cortex-x4`、`-march=armv9-a`；改用默认目标或 `-mcpu=native+nosve` / `-march=armv8.6-a+dotprod+i8mm+bf16`。
- **Node 原生模块**：`npm install` 若跳过原生构建，执行 `npm rebuild <包>` 并在实际工作区验证 `.node` 可加载。
- **Android 资源链接**：本机未随包分发 `android.jar`；仅做资源链接时可用 `/system/framework/framework-res.apk` 作为 `-I` 替身。
- **内存与并发**：优先用 `make -j$(cc-mem jobs)`；`cc-mem run` 可能停止后台应用，未经用户同意不要默认调用。

## 验收
运行最小可执行产物或单测，确认退出码为 0 且无 `SIGILL` / 动态库缺失错误。
