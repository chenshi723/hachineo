# 时区、字体与编辑器语法

## 适用条件
程序退出码为 0 但时间偏差、中文字体渲染成方框、Python 报 `ZoneInfoNotFoundError` 或 Helix 无语法高亮时参考。

## 如何检查
- 设备时区：`getprop persist.sys.timezone`
- 字体环境变量：`printf '%s\n' "$TYPST_FONT_PATHS"`
- Python 时区包：`python3 -c 'import zoneinfo; print(zoneinfo.ZoneInfo("Asia/Shanghai"))'`

## 处理原则
- **Java 时区**：Android 上 Java 默认可能落回 GMT；启动时显式传入 `TZ=$(getprop persist.sys.timezone)` 或 `-Duser.timezone=...`。
- **Python `zoneinfo`**：隔离新建的 `venv` 若缺少系统 zoneinfo 目录，在虚拟环境内安装 `pip install tzdata`。
- **Typst 中文字体**：保持 `TYPST_FONT_PATHS=/system/fonts`（子进程若清空环境需显式透传）。
- **Helix (`hx`) 语法**：仅按需安装所需语言 `hx-grammar <语言...>`，避免执行全量拉取 `hx --grammar fetch`。

## 验收
运行最小复现（打印本地时间或编译含中文的测试页），确认时间与字形输出正确，而非仅检查退出码 0。
