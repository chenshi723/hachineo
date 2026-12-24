# PDF 工具箱

[English](pdf-tools.md) · **简体中文**

原生右栏工具面板中的 **PDF 工具箱（`PdfToolboxPanel`）** 提供完全离线的本地 PDF 处理：合并 PDF、提取页面、拆成单页、旋转页面、压缩 PDF 与 PDF 转图片。所有处理都在本机工具链中完成，不经过 AI 模型、不消耗模型额度，且**绝不覆盖原文件**。

## 入口与使用

1. **安装依赖组件**：在 **扩展 → 可选组件** 安装 **PDF 工具箱（`pdf-tools`）**（提供 `qpdf`、`pdftoppm`、`pdfinfo`、`pdf-shrink`）。压缩操作还依赖基础工具包中的 Ghostscript（`gs`）。打开工具箱时会自动请求 `GET /api/pdf/tools` 探测可用项，缺少对应工具的操作按钮会自动置灰并提示。
2. **打开原生 PDF 工具箱**：
   - 在原生右栏 **文件面板** 顶部操作栏点击 **PDF 工具箱**（宽屏停靠在对话右侧，窄屏以全窗格覆盖层展开）；
   - 或在 **PDF 文档查看器**（`DocumentToolPanel`）顶栏直接点击 **PDF** 按钮（自动预填当前正在浏览的 PDF）。
3. **选择文件**：点击 **选择 PDF…**（`PdfFileChooser`）在当前网关可见目录中浏览并多选最多 **20** 份 PDF（如需处理系统其他目录的外部文件，可先通过文件栏或系统分享导入工作区 `uploads/`）。选中多份时会自动切换为「合并 PDF」，并可通过行内 `↑` 调整顺序或 `×` 移除。
4. **配置操作参数**：
   - **合并 PDF（`merge`）**：按列表顺序合并 2–20 份 PDF，输出 `result.pdf`。
   - **提取页面（`extract`）** / **拆成单页（`split`）**：页码支持 `1-3,5` 格式（留空表示全部），重复页码只处理一次，范围必须从小到大，按填写顺序输出 `result.pdf` 或 `page-0001.pdf` 等。
   - **旋转页面（`rotate`）**：支持 `90°` / `180°` / `270°` 顺时针旋转选定页码。
   - **压缩 PDF（`compress`）**：调用 `pdf-shrink` + `gs`，提供 **电子书（`ebook`）**、**小文件（`screen`）**、**打印（`printer`）** 三档；若压缩后体积未缩小会明确提示，原文件照常保留。
   - **PDF 转图片（`images`）**：支持 **72 DPI / 150 DPI** 与 **PNG / JPEG**，输出 `page-1.png` 等（序号按选页后的顺序递增），单页栅格长边超过 2048 px 时自动封顶。
5. **设置输出目录并开始**：填写一个**尚不存在**的输出文件夹完整路径（默认自动预填 `<当前目录>/pdf-<时间戳>`），点击 **开始处理**。完成后可直接在结果区点击打开单个结果文件、点 **分享** 唤起系统分享面板，或点击 **前往结果文件夹** 跳回文件树浏览。

关闭 `PdfToolboxPanel` 不会中断正在运行的后台任务；重新打开工具箱会自动恢复轮询本次运行中的任务状态，并可随时点击 **取消任务**。应用或网关进程重启后不会恢复内存任务记录，但已经交付落盘的结果文件仍可通过文件面板正常访问。

## 限制与边界

- **并发与输入上限**：同一时间仅允许运行 **1** 个任务；合并支持 **2–20** 份 PDF，其余操作一次 **1** 份；输入文件合计上限 **256 MB**。
- **页数与图片尺寸上限**：页操作与合并合计最多 **1,000 页**；PDF 转图片最多 **100 页**，72 / 150 DPI，PNG / JPEG，长边封顶 **2048 px**（先由 `pdfinfo` 计算真实栅格尺寸，仅超限时缩放）。
- **超时与磁盘保护**：单个子工具最长运行 **2 分钟（120 秒）**，整个任务最长 **5 分钟（300 秒）**；输出总计上限 **512 MB**，可用磁盘空间低于 **64 MB** 时自动中止（每秒巡检一次，极短时间内的瞬时峰值可能略超阈值）。
- **不支持的场景**：不支持输入密码，加密、损坏或无法解析的 PDF 会干净失败且不改动源文件；不提供 OCR、PDF 转 Word 或电子签名编辑（旋转、提取与重写可能使原有数字签名失效，请妥善保留原件）。

## 架构与开发验证

- **原生表单与网关接口**：原生 UI 层由 [`PdfToolboxPanel.java`](../android/java/ha/chi/neo/ui/web/PdfToolboxPanel.java)、[`PdfFileChooser.java`](../android/java/ha/chi/neo/ui/shell/PdfFileChooser.java) 与纯 JVM 校验模型 [`PdfToolRequest.java`](../android/java/ha/chi/neo/ui/model/PdfToolRequest.java) 构成，经已鉴权的本机回环路由 `/api/pdf/tools`、`/api/pdf/start`、`/api/pdf/job`、`/api/pdf/cancel` 与 [`gateway/gw/pdf-tools.mjs`](../gateway/gw/pdf-tools.mjs) 通信。
- **安全边界**：所有输入输出路径经过 `safeFilePath` / `safeWritePath` 校验；输入以 `O_NOFOLLOW` 打开、核验 `%PDF-` 文件头与复制前后 `fstat` 变更，拷入独立 `0700` 临时工作目录；底层 `qpdf` / `pdftoppm` / `pdf-shrink` 全部以 `argv` + `shell: false` 启动并挂子进程运行标记；结果目录仅在全部处理成功后以排他 `mkdir` + `COPYFILE_EXCL` 交付，中途出错自动回滚本次新建文件。
- **测试命令**：改动后请运行 `node scripts/test.mjs pdf-tools` 与 `sh scripts/java-tests.sh`，并按 [CONTRIBUTING.zh-CN.md](../CONTRIBUTING.zh-CN.md) 完成 Android 真机文件选择、工具包执行与分享验证。
