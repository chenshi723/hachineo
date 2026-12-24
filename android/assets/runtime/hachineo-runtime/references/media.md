# 音视频、Office、图像与排版

## 适用条件
处理视频转码、截图、Office 转换、图像编辑、PDF/Typst 排版或压缩归档时参考。

## 如何检查
- 先查用途候选：`cc-tools lookup video.transcode`、`cc-tools lookup office.convert`、`cc-tools lookup web.screenshot`、`cc-tools lookup typeset.pdf`
- 在实际执行环境核实命令：`command -v ffmpeg ffprobe magick typst soffice office-convert 7z`

## 处理原则
- **音视频转码**：候选为 `ffmpeg` / `ffprobe`。尝试硬件编码前先检查编码器是否可用（`-c:v h264_mediacodec` 或 `hevc_mediacodec` 配 `-pix_fmt nv12`）；若机型无可用硬编或样片失败，退回 `libx264`。
- **Office 转换**：`office-convert` 与 `soffice` 均仅是候选，不可假定已安装。若本机已安装 LibreOffice，仅用无头模式 `soffice --headless --convert-to pdf --outdir <目录> <文件>`（本机无 X11，不要启动 GUI）。
- **网页截图与排版**：无头浏览器、ImageMagick (`magick`)、Typst (`typst`)、7-Zip (`7z`) 均先核实存在且未被用户停用。
- **原生绑定内存**：使用 WebAssembly 或原生图像绑定（如 `resvg-wasm`、`sharp`）后及时显式释放资源。

## 验收
用最小样片或单页文档验证输出文件存在、非空且能被 `file` / `ffprobe` / `pdfinfo` 正常识别。
