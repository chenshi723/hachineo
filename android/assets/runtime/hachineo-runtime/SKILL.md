---
name: hachineo-runtime
description: 在 HachiNeo 选择本机截图、Office、排版、3D、音视频工具，或排查模块缺失、Android 编译、SIGSYS、SIGILL、断点、字体和时区问题时使用。
---

先确定任务要在本机运行，还是仅为其他平台写代码。普通阅读和问答无需检查环境。
按用途运行 `cc-tools lookup <用途>`，或用 `cc-tools which <命令>` 查询候选与来源。
候选不等于可用。在实际任务环境用 `command -v` 核实，必要时用最小无副作用样本验证结果。
命令有多个来源时逐个核对。尊重停用状态，不代用户打开模块、组件或设备权限。
缺少工具包模块或组件时说明扩展页入口；普通系统包和项目依赖分别处理，不重复安装。
编译和链接查 `references/build.md`；格式、编解码和硬编查 `references/media.md`；
信号与调试查 `references/debug.md`；字体和时区查 `references/locale.md`。
只读本次相关章节。返回实际产物或明确的阻塞原因，不把“可解析”称作“已验证成功”。
