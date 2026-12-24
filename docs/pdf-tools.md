# PDF Toolbox

**English** · [简体中文](pdf-tools.zh-CN.md)

The native right-pane **PDF Toolbox (`PdfToolboxPanel`)** performs fully offline, on-device PDF processing: **Merge**, **Extract pages**, **Split into single pages**, **Rotate pages**, **Compress PDF**, and **PDF to images**. Everything runs locally using the installed CLI toolchain—files never leave the device, zero AI model quota is consumed, and **original files are never overwritten**.

## Entry points & usage

1. **Install optional tools**: Go to **Extensions → Optional components** and install **PDF Toolbox (`pdf-tools`)** (provides `qpdf`, `pdftoppm`, `pdfinfo`, and `pdf-shrink`). Compression also requires Ghostscript (`gs`) from the base devkit. Opening the panel automatically probes `GET /api/pdf/tools` and disables any operation whose required binaries are missing.
2. **Open the native PDF Toolbox**:
   - Tap **PDF Toolbox** in the right-side native **Files panel** toolbar (docks side by side with the chat on wide windows, or opens as a full-pane overlay on narrow windows);
   - Or tap **PDF** directly in the top bar of the built-in **PDF viewer** (`DocumentToolPanel`) to open the toolbox with the active PDF pre-selected.
3. **Select input PDFs**: Tap **Choose PDF…** (`PdfFileChooser`) to browse and multi-select up to **20** PDFs visible to the local gateway (to process files stored elsewhere on Android, import them into workspace `uploads/` first via the Files panel or Android Share). Selecting two or more files automatically switches the operation to **Merge PDF**; use `↑` to reorder items or `×` to remove them.
4. **Configure operation options**:
   - **Merge (`merge`)**: Combines 2–20 PDFs in list order into `result.pdf`.
   - **Extract (`extract`)** / **Split (`split`)**: Accepts page ranges such as `1-3,5` (leave blank for all pages). Duplicate page numbers are processed once, ranges must be ascending, and segments are written in the order specified as `result.pdf` or `page-0001.pdf`, etc.
   - **Rotate (`rotate`)**: Rotates selected pages clockwise by `90°`, `180°`, or `270°`.
   - **Compress (`compress`)**: Runs `pdf-shrink` + Ghostscript with **ebook**, **screen** (smaller file), or **printer** presets. If the output is not smaller than the input, the panel shows an explicit notice while keeping the original untouched.
   - **PDF to images (`images`)**: Renders up to 100 selected pages at **72 DPI** or **150 DPI** in **PNG** or **JPEG** (`page-1.png`, numbered in selected order), automatically capping the long edge at 2048 px when needed.
5. **Choose a new output folder and start**: Enter a full path for a **not-yet-existing** output directory (pre-populated as `<current-folder>/pdf-<timestamp>`) and tap **Start**. When complete, you can preview individual output files directly, tap **Share** to send any result via Android's share sheet, or tap **Open output folder** to jump straight into the Files panel.

Closing `PdfToolboxPanel` does **not** stop an in-progress background job; reopening the toolbox automatically resumes polling the active job ID so you can monitor progress or tap **Cancel**. Restarting the app or gateway clears the in-memory job list, while any completed output files remain safely on disk.

## Limits & boundaries

- **Concurrency & input caps**: **1** active job at a time; Merge accepts **2–20** PDFs, all other operations accept **1** PDF; total input size ≤ **256 MB**.
- **Page & raster limits**: Page operations and Merge handle up to **1,000 pages** total; PDF-to-images handles up to **100 pages** at 72 / 150 DPI in PNG / JPEG with the long edge capped at **2048 px** (computed via `pdfinfo` so small pages are not unnecessarily upscaled).
- **Timeouts & storage guards**: Individual CLI tool timeout **2 minutes (120 s)**, overall job timeout **5 minutes (300 s)**; total output size ≤ **512 MB**; aborts automatically if available storage drops below **64 MB** (checked every 1 s, so very brief spikes may momentarily exceed the threshold).
- **Unsupported features**: Password-protected PDFs are not supported—encrypted, corrupt, or unparseable files fail cleanly without touching the source file. OCR, PDF-to-Word conversion, and digital signature editing are out of scope (rotating, extracting, or rewriting a PDF may invalidate existing digital signatures; always keep originals).

## Architecture & developer verification

- **Native form & gateway routes**: The native UI consists of [`PdfToolboxPanel.java`](../android/java/ha/chi/neo/ui/web/PdfToolboxPanel.java), [`PdfFileChooser.java`](../android/java/ha/chi/neo/ui/shell/PdfFileChooser.java), and the pure-JVM validator [`PdfToolRequest.java`](../android/java/ha/chi/neo/ui/model/PdfToolRequest.java), communicating with [`gateway/gw/pdf-tools.mjs`](../gateway/gw/pdf-tools.mjs) over the authenticated loopback routes `/api/pdf/tools`, `/api/pdf/start`, `/api/pdf/job`, and `/api/pdf/cancel`.
- **Safety invariants**: All paths pass `safeFilePath` / `safeWritePath`; inputs are opened with `O_NOFOLLOW`, verified for the `%PDF-` header and unchanged `fstat` metadata, and copied into a `0700` isolated temp workspace; CLI tools (`qpdf`, `pdftoppm`, `pdf-shrink`) run via `argv` with `shell: false`; the visible destination directory is created exclusively (`mkdir` + `COPYFILE_EXCL`) only after processing succeeds, rolling back newly created files on failure.
- **Verification**: Run `node scripts/test.mjs pdf-tools` and `sh scripts/java-tests.sh`, and follow [CONTRIBUTING.md](../CONTRIBUTING.md) for on-device Android verification of file picking, devkit execution, and system sharing.
