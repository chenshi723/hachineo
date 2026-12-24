# 大屏与折叠屏布局

[English](large-screen.md) · **简体中文**

HachiNeo 的 P4 纯原生工作台（`NativeWorkspaceShell`）完全基于 Android 原生视图构建，根据**窗口宽度**连续适配布局（而非单纯看横竖屏——手机横屏宽而矮、大折叠展开接近正方形、分屏只占半个屏幕）。

## 响应式三栏断点

`WorkspaceColumns` 在每次测量时调用纯 JVM 几何求解器 `WorkspaceGeometry`，按 `WorkspaceGeometry.Limits` 断点自动排版：

| 窗口宽度（dp） | 布局形态 | 交互行为 |
|---|---|---|
| `< 840` | **单栏聚焦** | 中栏对话（或停靠整页）占满窗口。左栏会话抽屉以模态浮层滑入（`NativeWorkspaceDrawerHost`，外侧两角按皮肤收圆 `21 dp` / 拾色 `16 dp`，支持 `OverlayDrawerSwipeHelper` 对话区横滑拉出与侧栏/遮罩横滑推回，配合跟手半透明遮罩）。打开文件树、终端或右栏工具时以全窗格覆盖层呈现，并自动收起软键盘。 |
| `≥ 840`（`dockAt`） | **双栏停靠** | 中栏对话与**左栏会话抽屉**或**右栏面板**（文件树 / 终端 / 工具面板）二者之一并排停靠。在双栏宽度下打开右栏面板时，左栏抽屉自动让位以确保对话阅读宽度充足（仍可通过顶栏按钮浮层拉出）。 |
| `≥ 1000`（`tripleAt`） | **三栏停靠** | 当窗口同时满足 `minDrawer + minChat + minFiles + 2 × divider` 时，左栏会话抽屉 + 中栏对话（或顶栏下方的停靠整页）+ 右栏文件树（或终端 / 工具面板）三栏同时常驻停靠。 |
| 矮横屏（`高 < 500`、`宽 ≥ 720` 且 `宽 > 高`） | **紧凑抽屉初值** | 若用户尚未手动拖拽保存过抽屉宽度，`ShellLayoutHelper.resolveInitialDrawerWidthDp` 会将左栏初始宽度设为紧凑下限 `240 dp`（而非平板默认 `286 dp`），把更多水平空间留给对话。 |

窗口变窄（进入分屏、转回竖屏或合上折叠屏）时，停靠面板会无缝退回覆盖层，当前会话、滚动位置与打开的文档状态全部保留。宽屏对话区内，`ShellLayoutHelper.horizontalReadingPadPx` 会为正文保持舒适的阅读行宽，并由 `ShellLayoutHelper.dispatchSplitInsets` 按栏精准分发状态栏、导航栏与挖孔屏安全边距（完整支持阿拉伯语等 RTL 镜像）。

### 三栏职责划分

- **左栏**：原生 `SessionDrawerView`（会话列表、搜索、书签、回收站、快捷固定项与账户菜单）。
- **中栏**：原生 `NativeChatView` + `ComposerView`，或在原生顶栏下方 `centerPageSlot` 中承接 9 个停靠整页（`sessions`、`projects`、`sched`、`bookmarks`、`usage`、`caps`、`ext`、`help`、`changelog`），切换整页时左栏与右栏保持原位可用。
- **右栏**：原生 `WorkspaceFilesController` 文件树，或临时接管右槽位的原生工具面板（`TerminalPane`、`WorkspaceViewerPanel`、`WorkspaceGitPanel`、`WorkspaceArchivePanel`、`PdfToolboxPanel`、`DocumentToolPanel`、`BrowserToolPanel`）；关闭工具后自动回到文件树，不丢失目录路径与栏宽偏好。

## 可拖拽分栏条与宽度记忆

停靠栏之间（`WorkspaceColumns`：`leftSplitter` 与 `rightSplitter`）以及手机/窄屏浮层会话抽屉外缘（`NativeWorkspaceDrawerHost`：`overlaySplitter`）共用同一原生分栏触区实现（`WorkspaceSplitter`）：

- **手势与外设细节**：停靠分栏触区宽 `10 dp`，手机浮层抽屉外缘触区宽 `16 dp`（居中骑跨抽屉边缘），拖拽或获焦时以主题强调色高亮；API 24+ 连接鼠标/触控板时自动切换双向水平缩放光标；RTL 布局自动反向计算位移；拖动过程经 `postOnAnimation` 对齐屏幕刷新帧提交，松手后才落盘保存宽度。
- **栏宽范围与持久化（`ThemePrefs`、`ShellLayoutHelper`、`WorkspaceColumns` & `NativeWorkspaceDrawerHost`）**：
  - **停靠左栏抽屉**：默认 `286 dp`，范围 `240–560 dp`（`drawer_w`）。
  - **浮层抽屉（手机 / 窄屏）**：默认 `286 dp`，范围 `200–560 dp`，最宽保留至少 `40 dp` 遮罩点击收起区域（`native_overlay_drawer_w`）。
  - **中栏对话**：受保护最小宽度 `340 dp`（`minChat`）。
  - **右栏文件树**：默认 `340 dp`，范围 `280–680 dp`（`native_files_w`）。
  - **终端与工具面板**：各自独立记忆宽度（`native_terminal_w`、`native_tool_w`）。
  - 当左右两栏竞争空间时，最近一次被拖拽的一侧优先保留宽度（`native_split_end`）。
- **一键复位**：双击（或点击 / 键盘触发）任意分栏条，该栏立刻恢复默认宽度。

## 返回键 / 返回手势优先级

`NativeWorkspaceShell.onBackPressed()` 按确定顺序消费返回操作：

1. 全窗设置覆盖层
2. 输入栏浮层（模型选择器、命令/`@` 补全、附件菜单）
3. 浮层态会话抽屉（停靠态抽屉不视为浮层）
4. 右栏工具面板内部返回（`ToolPanel.back()`，无历史则关闭工具）
5. 已打开的终端面板
6. 右栏文件树内部目录回退（文件栏可见时）
7. 窄屏下的模态文件覆盖层
8. 中栏停靠整页

停靠侧栏属于常驻工作台结构而非临时浮层，返回手势会优先收起当前焦点任务，不会意外把整个大屏工作台折回单栏。

## 折叠屏姿态适配

HachiNeo 通过 [`Fold.java`](../android/java/ha/chi/neo/Fold.java) 零外部依赖反射调用系统自带的厂商窗口扩展库（`androidx.window.extensions.WindowExtensionsProvider`，同时兼容厂商 API 级别 1 的 `Activity` 监听与级别 2+ 的 `Context` 监听）。清单将其声明为可选库，非折叠屏设备不受任何影响。

`NativeHostBridge.attachFold()` 将实时窗口坐标折痕矩形直接交给 `WorkspaceColumns`，换算为逻辑起止区间（自动处理 RTL 镜像与软键盘底边距），并对零宽折痕至少保留 **4 dp** 非交互安全缝，确保任何文字与触区都不跨压铰链。`WorkspaceGeometry.folded()` 随姿态自动分配物理屏面：

| 折叠姿态 | 布局策略 |
|---|---|
| **三折叠**（两条竖向折痕） | 左栏抽屉、中栏对话与右栏文件/工具分别落入三扇物理屏面；分栏线对齐物理铰链（不移动）。 |
| **左右对折**（一条竖向折痕，展开） | 左扇放停靠抽屉，右扇放完整对话；打开文件树、终端或右栏工具时左抽屉自动让位，由对话与右栏各自独占一扇屏面，绝不横跨折痕。 |
| **上下翻折**（悬停 / 半开） | `WorkspaceGeometry.tallestSegment()` 将主工作区放入折痕上方或下方较高的无遮挡区间，同时 `NativeWorkspaceShell` 在软键盘抬升时扣除 `spaceBelowChat()`，避免内容被顶过折痕。 |

- **开关**：**设置 → 通用**常驻显示折叠屏布局开关（`cc_lay_fold`），可随时关闭退回普通宽度断点。
- **无真机时用模拟器测试**：可在 Android 模拟器上注入折痕特征：

```sh
adb shell settings put global display_features "fold-[l,t,r,b]-flat"
```

将 `-flat` 换为 `-half-opened` 可测半开态，多条折痕用 `;` 分隔可测三折叠；带虚拟铰链传感器的 AVD 启动后以铰链角度传感器为准。

## 代码位置

| 文件 | 职责 |
|---|---|
| [`NativeWorkspaceShell.java`](../android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java) | P4 原生工作台总装配、左/中/右/设置层调度、IME 抬升与返回栈 |
| [`WorkspaceColumns.java`](../android/java/ha/chi/neo/ui/shell/WorkspaceColumns.java) | 自定义三栏容器，管理各栏测量排布、双分栏条、覆盖态焦点隔离与折痕坐标转换 |
| [`WorkspaceGeometry.java`](../android/java/ha/chi/neo/ui/shell/WorkspaceGeometry.java) | 纯 JVM 像素级布局求解器（单/双/三栏断点、折叠屏分扇、宽度夹紧） |
| [`WorkspaceSplitter.java`](../android/java/ha/chi/neo/ui/shell/WorkspaceSplitter.java) | 帧对齐拖拽分栏触区（触摸、鼠标光标、RTL 镜像、双击复位） |
| [`ShellLayoutHelper.java`](../android/java/ha/chi/neo/ui/shell/ShellLayoutHelper.java) | 矮横屏初始抽屉宽度、宽屏阅读留白、按栏安全边距分发 |
| [`Fold.java`](../android/java/ha/chi/neo/Fold.java) | 零依赖反射桥接 `androidx.window.extensions` 折叠特性监听 |
